#!/usr/bin/env node
// Muse Phone CLI — drives the "뮤즈 폰 조종" Android app over the tailnet.
// Single file, zero dependencies (Node 18+). Every invocation prints exactly one JSON
// document to stdout and exits 0 on success, 1 on failure. Never prompts.
//
// Connection: Muse VM -> runtime proxy (HTTPS_PROXY host, port 3130) -> HTTP CONNECT
// <phone tailnet IP>:8790 -> WebSocket (hand-rolled client) -> phone app.
// --direct skips the proxy (local tests, or a machine that is itself on the tailnet).

import net from 'node:net';
import tls from 'node:tls';
import http from 'node:http';
import https from 'node:https';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const VERSION = 1;
const CONNECT_TIMEOUT_MS = 10_000;
const CMD_TIMEOUT_MS = 30_000;
const MAX_MESSAGE = 64 * 1024 * 1024;

// ---------- errors / output ----------
class CliError extends Error {
  constructor(code, message, extra) { super(message || code); this.code = code; this.extra = extra; }
}

function emit(obj, code) {
  process.stdout.write(JSON.stringify(obj, null, 2) + '\n');
  process.exitCode = code;
}

// ---------- args ----------
export function parseArgs(argv) {
  const flags = {};
  const pos = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--') { pos.push(...argv.slice(i + 1)); break; }
    if (a.startsWith('--')) {
      const eq = a.indexOf('=');
      if (eq > 0) { flags[a.slice(2, eq)] = a.slice(eq + 1); continue; }
      const name = a.slice(2);
      const BOOL = new Set(['direct', 'submit', 'replace', 'confirmed', 'continue-on-error', 'text', 'all', 'help', 'keep-base64', 'stdin']);
      if (BOOL.has(name)) flags[name] = true;
      else { flags[name] = argv[i + 1]; i++; }
    } else pos.push(a);
  }
  return { flags, pos };
}

// ---------- config ----------
export function configPath(flags = {}) {
  return flags.config || process.env.MUSE_PHONE_CONFIG ||
    path.join(os.homedir(), '.config', 'muse-phone', 'config.json');
}

export function loadConfig(flags = {}) {
  const p = configPath(flags);
  let cfg = {};
  if (fs.existsSync(p)) {
    try { cfg = JSON.parse(fs.readFileSync(p, 'utf8')); }
    catch { throw new CliError('config_invalid', `설정 파일 JSON 파싱 실패: ${p}`); }
  }
  if (flags.host) cfg.host = flags.host;
  if (flags.port) cfg.port = Number(flags.port);
  if (process.env.MUSE_PHONE_TOKEN) cfg.token = process.env.MUSE_PHONE_TOKEN;
  if (!cfg.host || !cfg.token) {
    throw new CliError('config_missing',
      `폰 주소/토큰이 설정되지 않았습니다. 'phone setup'으로 ${p} 를 만드세요.`, { config: p });
  }
  cfg.port = cfg.port || 8790;
  return cfg;
}

// Pair string shown by the phone app: musephone://<host>:<port>/<token>
export function parsePairString(s) {
  const m = /^musephone:\/\/([^/:]+):(\d+)\/([A-Za-z0-9_\-]{16,})\s*$/.exec(String(s).trim());
  if (!m) return null;
  return { host: m[1], port: Number(m[2]), token: m[3] };
}

function writeConfig(p, cfg) {
  fs.mkdirSync(path.dirname(p), { recursive: true, mode: 0o700 });
  fs.writeFileSync(p, JSON.stringify(cfg, null, 2) + '\n', { mode: 0o600 });
  try { fs.chmodSync(p, 0o600); } catch {}
}

// ---------- proxy ----------
export function proxyFor(flags = {}, cfg = {}) {
  if (flags.direct || cfg.direct) return null;
  const raw = process.env.HTTPS_PROXY || process.env.https_proxy || process.env.HTTP_PROXY || process.env.http_proxy;
  if (!raw) return null;
  let u;
  try { u = new URL(raw.includes('://') ? raw : `http://${raw}`); }
  catch { throw new CliError('proxy_error', 'HTTPS_PROXY 형식을 해석할 수 없습니다'); }
  const port = Number(flags['proxy-port'] || process.env.MUSE_PHONE_PROXY_PORT || cfg.proxyPort || 3130);
  const auth = u.username ? Buffer.from(`${decodeURIComponent(u.username)}:${decodeURIComponent(u.password)}`).toString('base64') : null;
  return { host: u.hostname, port, auth };
}

function readHttpHead(sock, deadline, initial = Buffer.alloc(0)) {
  // Resolves { head, rest } once \r\n\r\n arrives.
  return new Promise((resolve, reject) => {
    let buf = Buffer.alloc(0);
    const onData = (d) => {
      buf = Buffer.concat([buf, d]);
      const i = buf.indexOf('\r\n\r\n');
      if (i >= 0) {
        cleanup();
        resolve({ head: buf.subarray(0, i).toString('latin1'), rest: buf.subarray(i + 4) });
      } else if (buf.length > 65536) { cleanup(); reject(new CliError('protocol_error', 'HTTP 헤더가 너무 깁니다')); }
    };
    const onEnd = () => { cleanup(); reject(new CliError('connect_refused', '상대가 연결을 닫았습니다')); };
    const onErr = (e) => { cleanup(); reject(netError(e)); };
    const t = setTimeout(() => { cleanup(); reject(new CliError('connect_timeout', '접속 시간 초과(10초). Tailscale/세션 상태를 확인하세요')); }, Math.max(1, deadline - Date.now()));
    function cleanup() { clearTimeout(t); sock.off('data', onData); sock.off('end', onEnd); sock.off('error', onErr); }
    sock.on('data', onData); sock.on('end', onEnd); sock.on('error', onErr);
    if (initial.length) onData(initial);
  });
}

function netError(e) {
  if (e instanceof CliError) return e;
  const code = e && e.code;
  if (code === 'ECONNREFUSED') return new CliError('connect_refused', '연결 거부: 폰 앱 세션이 꺼져 있을 가능성이 큽니다(폰에서 Start 필요)');
  if (code === 'ETIMEDOUT' || code === 'EHOSTUNREACH' || code === 'ENETUNREACH') return new CliError('connect_timeout', `폰에 닿지 않습니다(${code}). Tailscale 상태를 확인하세요`);
  return new CliError('connect_failed', `${code || ''} ${e && e.message || e}`.trim());
}

function tcpConnect(host, port, deadline) {
  return new Promise((resolve, reject) => {
    const sock = net.connect({ host, port });
    const t = setTimeout(() => { sock.destroy(); reject(new CliError('connect_timeout', '접속 시간 초과(10초). Tailscale/세션 상태를 확인하세요')); }, Math.max(1, deadline - Date.now()));
    sock.once('connect', () => { clearTimeout(t); sock.setNoDelay(true); resolve(sock); });
    sock.once('error', (e) => { clearTimeout(t); reject(netError(e)); });
  });
}

async function openTunnel(cfg, flags, deadline) {
  const proxy = proxyFor(flags, cfg);
  if (!proxy) return { sock: await tcpConnect(cfg.host, cfg.port, deadline), rest: Buffer.alloc(0), via: 'direct' };
  const sock = await tcpConnect(proxy.host, proxy.port, deadline);
  const target = `${cfg.host}:${cfg.port}`;
  let req = `CONNECT ${target} HTTP/1.1\r\nHost: ${target}\r\n`;
  if (proxy.auth) req += `Proxy-Authorization: Basic ${proxy.auth}\r\n`;
  sock.write(req + '\r\n');
  const { head, rest } = await readHttpHead(sock, deadline);
  const status = Number((/^HTTP\/1\.[01] (\d{3})/.exec(head) || [])[1]);
  if (status !== 200) {
    sock.destroy();
    const line = head.split('\r\n')[0];
    if (status === 502 || status === 503 || status === 504)
      throw new CliError('connect_refused', `프록시가 폰에 접속하지 못했습니다(${line}). 세션 Start/Tailscale 확인`);
    if (status === 403 || status === 407)
      throw new CliError('proxy_denied', `프록시가 접속을 거부했습니다(${line}). 테일넷 첫 접속 승인이 필요할 수 있습니다`);
    throw new CliError('proxy_error', `프록시 CONNECT 실패: ${line}`);
  }
  return { sock, rest, via: `proxy:${proxy.port}` };
}

// ---------- WebSocket client codec ----------
export function encodeFrame(opcode, payload, mask = true) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload ?? '', 'utf8');
  const len = data.length;
  let header;
  if (len < 126) { header = Buffer.alloc(2); header[1] = len; }
  else if (len < 65536) { header = Buffer.alloc(4); header[1] = 126; header.writeUInt16BE(len, 2); }
  else { header = Buffer.alloc(10); header[1] = 127; header.writeBigUInt64BE(BigInt(len), 2); }
  header[0] = 0x80 | opcode;
  if (!mask) return Buffer.concat([header, data]);
  header[1] |= 0x80;
  const key = crypto.randomBytes(4);
  const out = Buffer.alloc(len);
  for (let i = 0; i < len; i++) out[i] = data[i] ^ key[i & 3];
  return Buffer.concat([header, key, out]);
}

// Incremental decoder. push(buf) returns complete frames [{fin, opcode, payload}].
export class FrameDecoder {
  constructor(max = MAX_MESSAGE) { this.buf = Buffer.alloc(0); this.max = max; }
  push(chunk) {
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    const frames = [];
    for (;;) {
      const b = this.buf;
      if (b.length < 2) break;
      const fin = (b[0] & 0x80) !== 0;
      const opcode = b[0] & 0x0f;
      const masked = (b[1] & 0x80) !== 0;
      let len = b[1] & 0x7f;
      let off = 2;
      if (len === 126) { if (b.length < 4) break; len = b.readUInt16BE(2); off = 4; }
      else if (len === 127) {
        if (b.length < 10) break;
        const big = b.readBigUInt64BE(2);
        if (big > BigInt(this.max)) throw new CliError('protocol_error', '프레임이 너무 큽니다');
        len = Number(big); off = 10;
      }
      if (len > this.max) throw new CliError('protocol_error', '프레임이 너무 큽니다');
      let key = null;
      if (masked) { if (b.length < off + 4) break; key = b.subarray(off, off + 4); off += 4; }
      if (b.length < off + len) break;
      let payload = Buffer.from(b.subarray(off, off + len));
      if (key) for (let i = 0; i < payload.length; i++) payload[i] ^= key[i & 3];
      frames.push({ fin, opcode, payload });
      this.buf = b.subarray(off + len);
    }
    return frames;
  }
}

class PhoneSocket {
  constructor(sock, rest) {
    this.sock = sock;
    this.dec = new FrameDecoder();
    this.parts = null; // fragmented message accumulator
    this.queue = [];
    this.waiters = [];
    this.closed = null;
    sock.on('data', (d) => this._feed(d));
    sock.on('close', () => this._close(new CliError('connection_closed', '폰이 연결을 닫았습니다(세션 종료/자동 종료/다른 접속)')));
    sock.on('error', (e) => this._close(netError(e)));
    if (rest && rest.length) this._feed(rest);
  }
  _feed(d) {
    let frames;
    try { frames = this.dec.push(d); } catch (e) { this._close(e); this.sock.destroy(); return; }
    for (const f of frames) {
      if (f.opcode === 0x9) { this.sock.write(encodeFrame(0xA, f.payload)); continue; } // ping -> pong
      if (f.opcode === 0xA) continue;
      if (f.opcode === 0x8) {
        const code = f.payload.length >= 2 ? f.payload.readUInt16BE(0) : 1005;
        const reason = f.payload.length > 2 ? f.payload.subarray(2).toString('utf8') : '';
        try { this.sock.write(encodeFrame(0x8, f.payload.subarray(0, 2))); } catch {}
        this.sock.end();
        this._close(reason === 'unauthorized' || code === 4001
          ? new CliError('unauthorized', '토큰 인증 실패. 설정 파일 토큰을 확인하세요(재시도 남발 금지)')
          : new CliError('connection_closed', `폰이 연결을 닫았습니다(${code}${reason ? ' ' + reason : ''})`));
        continue;
      }
      if (f.opcode === 0x1 || f.opcode === 0x2) {
        if (f.fin) this._message(f.payload);
        else this.parts = [f.payload];
      } else if (f.opcode === 0x0 && this.parts) {
        this.parts.push(f.payload);
        if (f.fin) { const all = Buffer.concat(this.parts); this.parts = null; this._message(all); }
      }
    }
  }
  _message(buf) {
    let msg;
    try { msg = JSON.parse(buf.toString('utf8')); } catch { return; }
    const w = this.waiters.findIndex((x) => x.match(msg));
    if (w >= 0) { const [x] = this.waiters.splice(w, 1); clearTimeout(x.t); x.resolve(msg); }
    else this.queue.push(msg);
  }
  _close(err) {
    if (this.closed) return;
    this.closed = err;
    for (const x of this.waiters.splice(0)) { clearTimeout(x.t); x.reject(err); }
  }
  send(obj) {
    if (this.closed) throw this.closed;
    this.sock.write(encodeFrame(0x1, JSON.stringify(obj)));
  }
  next(match, timeoutMs, timeoutError) {
    const i = this.queue.findIndex(match);
    if (i >= 0) return Promise.resolve(this.queue.splice(i, 1)[0]);
    if (this.closed) return Promise.reject(this.closed);
    return new Promise((resolve, reject) => {
      const x = { match, resolve, reject, t: setTimeout(() => {
        const k = this.waiters.indexOf(x); if (k >= 0) this.waiters.splice(k, 1);
        reject(timeoutError);
      }, timeoutMs) };
      this.waiters.push(x);
    });
  }
  drainEvents() {
    const ev = this.queue.filter((m) => m.type === 'event');
    this.queue = this.queue.filter((m) => m.type !== 'event');
    return ev;
  }
  close() {
    if (!this.closed) { try { this.sock.write(encodeFrame(0x8, Buffer.from([0x03, 0xe8]))); } catch {} }
    this._close(new CliError('connection_closed', 'closed'));
    this.sock.end();
    setTimeout(() => this.sock.destroy(), 200).unref();
  }
}

export async function connect(cfg, flags = {}) {
  const deadline = Date.now() + CONNECT_TIMEOUT_MS;
  const { sock, rest, via } = await openTunnel(cfg, flags, deadline);
  const key = crypto.randomBytes(16).toString('base64');
  const hostHeader = `${cfg.host}:${cfg.port}`;
  sock.write(`GET / HTTP/1.1\r\nHost: ${hostHeader}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n` +
    `Sec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`);
  const { head, rest: after } = await readHttpHead(sock, deadline, rest);
  const status = Number((/^HTTP\/1\.1 (\d{3})/.exec(head) || [])[1]);
  const accept = (/\r\nsec-websocket-accept:\s*(\S+)/i.exec(head) || [])[1];
  const expected = crypto.createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  if (status !== 101 || accept !== expected) {
    sock.destroy();
    throw new CliError('handshake_failed', `WebSocket 핸드셰이크 실패: ${head.split('\r\n')[0]}`);
  }
  const ws = new PhoneSocket(sock, after);
  ws.send({ type: 'hello', role: 'muse', token: cfg.token, version: VERSION });
  const welcome = await ws.next((m) => m.type === 'welcome' || m.type === 'error' ||
    (m.type === 'result' && m.ok === false), Math.max(1, deadline - Date.now()),
    new CliError('connect_timeout', '폰이 인사(welcome)에 응답하지 않았습니다'));
  if (welcome.type !== 'welcome') {
    ws.close();
    const code = welcome.error || 'unauthorized';
    throw new CliError(code, code === 'unauthorized' ? '토큰 인증 실패. 설정 파일 토큰을 확인하세요(재시도 남발 금지)' : (welcome.message || code));
  }
  ws.welcome = welcome;
  ws.via = via;
  return ws;
}

let seq = 0;
export async function call(ws, cmd, args = {}, timeoutMs = CMD_TIMEOUT_MS) {
  const id = `c-${Date.now().toString(36)}-${++seq}`;
  ws.send({ type: 'cmd', id, cmd, args });
  // No blind retransmit on timeout: a duplicated tap is worse than an error.
  return ws.next((m) => m.type === 'result' && m.id === id, timeoutMs,
    new CliError('timeout', `명령 응답 시간 초과(${Math.round(timeoutMs / 1000)}초). 재전송하지 않았습니다. 화면을 재확인하세요`, { cmd }));
}

// ---------- command mapping ----------
const num = (v, name) => {
  const n = Number(v);
  if (!Number.isFinite(n)) throw new CliError('invalid_args', `${name} 숫자가 필요합니다`);
  return Math.round(n);
};
const coord = (v, name) => {
  const n = num(v, name);
  if (n < 0 || n > 1000) throw new CliError('invalid_args', `${name}는 0–1000 정규화 좌표여야 합니다`);
  return n;
};

const ALIASES = { ui: 'ui_tree', 'ui-tree': 'ui_tree', 'long-press': 'long_press', 'wait-voice': 'wait_voice', 'tap-text': 'tap', 'fastlane-stop': 'fastlane_stop', 'fastlane-log': 'fastlane_log' };

// Turns CLI words into a protocol {cmd, args}. Exported for tests.
// --for carries the user's own words so the phone's Jev gate can tell whether a step was asked for.
export function buildCommand(name, pos, flags) {
  const c = buildPlain(name, pos, flags);
  if (flags.for && ['tap', 'type', 'key'].includes(c.cmd)) c.args.request = String(flags.for).slice(0, 400);
  return c;
}

function buildPlain(name, pos, flags) {
  const cmd = ALIASES[name] || name;
  switch (cmd) {
    case 'status': case 'screenshot': case 'fastlane_stop': case 'fastlane_log': return { cmd, args: {} };
    case 'check': {
      const condition = pos.join(' ');
      if (!condition) throw new CliError('invalid_args', 'check "<화면에서 확인할 내용>"');
      return { cmd, args: { condition } };
    }
    case 'ui_tree': return { cmd, args: flags.all ? { all: true } : {} };
    case 'tap': {
      const confirmed = !!flags.confirmed;
      if (name === 'tap-text') {
        const text = pos.join(' ');
        if (!text) throw new CliError('invalid_args', 'tap-text "<문구>"');
        return { cmd, args: { text, confirmed } };
      }
      if (pos.length < 2) throw new CliError('invalid_args', 'tap <x> <y> (0–1000)');
      const a = { x: coord(pos[0], 'x'), y: coord(pos[1], 'y'), confirmed };
      if (flags.what) a.what = String(flags.what).slice(0, 160);
      return { cmd, args: a };
    }
    case 'long_press': {
      if (pos.length < 2) throw new CliError('invalid_args', 'long-press <x> <y> [ms]');
      const a = { x: coord(pos[0], 'x'), y: coord(pos[1], 'y') };
      if (pos[2]) a.ms = num(pos[2], 'ms');
      return { cmd, args: a };
    }
    case 'swipe': {
      if (pos.length < 4) throw new CliError('invalid_args', 'swipe <x1> <y1> <x2> <y2> [ms]');
      const a = { x1: coord(pos[0], 'x1'), y1: coord(pos[1], 'y1'), x2: coord(pos[2], 'x2'), y2: coord(pos[3], 'y2') };
      if (pos[4]) a.ms = num(pos[4], 'ms');
      return { cmd, args: a };
    }
    case 'scroll': {
      // Convenience: finger moves opposite to content direction.
      const dir = (pos[0] || 'down').toLowerCase();
      const map = { down: [500, 750, 500, 300], up: [500, 300, 500, 750], left: [200, 500, 800, 500], right: [800, 500, 200, 500] };
      const v = map[dir];
      if (!v) throw new CliError('invalid_args', 'scroll up|down|left|right');
      return { cmd: 'swipe', args: { x1: v[0], y1: v[1], x2: v[2], y2: v[3], ms: 350 } };
    }
    case 'type': {
      const text = pos.join(' ');
      if (!text) throw new CliError('invalid_args', 'type "<텍스트>" [--submit] [--replace]');
      return { cmd, args: { text, submit: !!flags.submit, replace: !!flags.replace, confirmed: !!flags.confirmed } };
    }
    case 'key': {
      const key = (pos[0] || '').toLowerCase();
      const ok = ['back', 'home', 'recents', 'notifications', 'quick-settings', 'quick_settings', 'enter', 'delete'];
      if (!ok.includes(key)) throw new CliError('invalid_args', `key ${ok.join('|')}`);
      return { cmd, args: { key: key.replace('-', '_'), confirmed: !!flags.confirmed } };
    }
    case 'launch': {
      const target = pos.join(' ');
      if (!target) throw new CliError('invalid_args', 'launch <패키지명|앱 이름|URI>');
      return { cmd, args: { target } };
    }
    case 'wait': return { cmd, args: { ms: Math.min(num(pos[0] ?? 1000, 'ms'), 10_000) } };
    case 'wait_voice': {
      const s = Math.min(num(flags.timeout ?? pos[0] ?? 60, 'timeout'), 300);
      return { cmd, args: { timeout_s: s } };
    }
    default: throw new CliError('invalid_args', `알 수 없는 명령: ${name}`);
  }
}

function timeoutFor(c) {
  if (c.cmd === 'wait_voice') return (c.args.timeout_s + 10) * 1000;
  if (c.cmd === 'wait') return c.args.ms + CMD_TIMEOUT_MS;
  return CMD_TIMEOUT_MS;
}

// Batch items: {"cmd":"tap","args":{...}} or CLI style {"cmd":"tap","x":1,"y":2} or ["tap", 500, 420].
export function normalizeBatchItem(item) {
  if (Array.isArray(item)) {
    const [name, ...rest] = item.map(String);
    const flags = {}; const pos = [];
    for (const r of rest) { if (r.startsWith('--')) flags[r.slice(2)] = true; else pos.push(r); }
    return buildCommand(name, pos, flags);
  }
  if (!item || typeof item.cmd !== 'string') throw new CliError('invalid_args', 'batch 항목에는 cmd가 필요합니다');
  const cmd = ALIASES[item.cmd] || item.cmd;
  if (cmd === 'scroll') return buildCommand('scroll', [item.dir || item.args?.dir || 'down'], {});
  const args = item.args ? { ...item.args } : Object.fromEntries(Object.entries(item).filter(([k]) => k !== 'cmd'));
  return { cmd, args };
}

function shotsDir(flags) {
  const base = flags['shots-dir'] || process.env.MUSE_PHONE_SHOTS || path.join(os.homedir(), 'workspace', 'phone-shots');
  const d = new Date();
  const day = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
  return path.join(base, day);
}

function saveShot(data, flags) {
  if (!data || !data.base64) return data;
  const dir = shotsDir(flags);
  fs.mkdirSync(dir, { recursive: true });
  const d = new Date();
  const name = `${String(d.getHours()).padStart(2, '0')}${String(d.getMinutes()).padStart(2, '0')}${String(d.getSeconds()).padStart(2, '0')}-${String(d.getMilliseconds()).padStart(3, '0')}.jpg`;
  const file = path.join(dir, name);
  fs.writeFileSync(file, Buffer.from(data.base64, 'base64'));
  const out = { ...data, path: file, bytes: fs.statSync(file).size };
  if (!flags['keep-base64']) delete out.base64;
  return out;
}

// Adds index + normalized center to every element so Muse can say "tap #12".
export function decorateTree(data) {
  if (!data || !Array.isArray(data.elements)) return data;
  data.elements = data.elements.map((e, i) => {
    const b = e.bounds || [0, 0, 0, 0];
    return { i, ...e, center: [Math.round((b[0] + b[2]) / 2), Math.round((b[1] + b[3]) / 2)] };
  });
  return data;
}

export function treeAsText(data) {
  return (data.elements || []).map((e) => {
    const label = e.password ? '[비밀번호]' : (e.text || e.desc || e.id || '');
    const flags = [e.clickable && 'click', e.editable && 'edit', e.scrollable && 'scroll', e.checked && 'checked', e.focused && 'focus'].filter(Boolean).join(',');
    return `#${e.i} ${e.class || ''} "${label}" @${e.center.join(',')}${flags ? ' ' + flags : ''}`;
  }).join('\n');
}

function shapeResult(c, res, flags) {
  if (!res.ok) return { ok: false, cmd: c.cmd, error: res.error || 'failed', message: res.message, data: res.data };
  let data = res.data || {};
  if (c.cmd === 'screenshot') data = saveShot(data, flags);
  if (c.cmd === 'ui_tree') {
    data = decorateTree(data);
    if (flags.text) data = { package: data.package, text: treeAsText(data), count: data.elements.length };
  }
  return { ok: true, cmd: c.cmd, data };
}

// ---------- fast lane token ----------
// A Gemini Live token: one session, half an hour at most. The API key never leaves this machine.
const GEMINI_BASE = 'https://generativelanguage.googleapis.com';

export function tokenRequest(minutes, now = Date.now()) {
  const m = Math.min(Math.max(1, minutes), 30);
  const expiresAt = now + m * 60_000;
  return { expiresAt, body: { uses: 1, expireTime: new Date(expiresAt).toISOString(), newSessionExpireTime: new Date(now + 2 * 60_000).toISOString() } };
}

// Accepts the API's JSON answer or the bare "auth_tokens/..." name.
export function parseLiveToken(input) {
  const s = String(input || '').trim();
  let token = s; let expiresAt = null;
  if (s.startsWith('{')) {
    let j; try { j = JSON.parse(s); } catch { throw new CliError('invalid_args', '토큰 JSON을 읽을 수 없습니다'); }
    token = j.name || ''; expiresAt = j.expireTime ? Date.parse(j.expireTime) : null;
  }
  if (!/^auth_tokens\/[\w.\-]{8,}$/.test(token)) throw new CliError('invalid_args', "'auth_tokens/…' 형식의 임시 토큰이 필요합니다");
  return { token, expiresAt: Number.isFinite(expiresAt) ? expiresAt : null };
}

// Regular outbound proxy (its own port, not the tailnet one).
async function viaProxy(host) {
  const raw = process.env.HTTPS_PROXY || process.env.https_proxy;
  if (!raw) return null;
  const u = new URL(raw.includes('://') ? raw : `http://${raw}`);
  const deadline = Date.now() + CONNECT_TIMEOUT_MS;
  const sock = await tcpConnect(u.hostname, Number(u.port || 80), deadline);
  let req = `CONNECT ${host}:443 HTTP/1.1\r\nHost: ${host}:443\r\n`;
  if (u.username) req += `Proxy-Authorization: Basic ${Buffer.from(`${decodeURIComponent(u.username)}:${decodeURIComponent(u.password)}`).toString('base64')}\r\n`;
  sock.write(req + '\r\n');
  const { head } = await readHttpHead(sock, deadline);
  if (!/^HTTP\/1\.[01] 200/.test(head)) { sock.destroy(); throw new CliError('proxy_error', `프록시 CONNECT 실패: ${head.split('\r\n')[0]}`); }
  return tls.connect({ socket: sock, servername: host });
}

export async function mintLiveToken(apiKey, minutes, base = process.env.MUSE_GEMINI_BASE || GEMINI_BASE) {
  const u = new URL('/v1beta/auth_tokens', base);
  const local = u.protocol === 'http:';
  if (local && u.hostname !== '127.0.0.1') throw new CliError('invalid_args', 'http 주소는 127.0.0.1 테스트에서만 씁니다');
  const { body, expiresAt } = tokenRequest(minutes);
  const socket = local ? null : await viaProxy(u.hostname);
  const text = JSON.stringify(body);
  const answer = await new Promise((resolve, reject) => {
    const req = (local ? http : https).request(u, {
      method: 'POST', timeout: 15_000, ...(socket && { createConnection: () => socket }),
      headers: { 'x-goog-api-key': apiKey, 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(text) },
    }, (res) => {
      const chunks = [];
      res.on('data', (d) => chunks.push(d));
      res.on('end', () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString('utf8') }));
      res.on('error', reject);
    });
    req.on('timeout', () => req.destroy(new CliError('connect_timeout', 'Gemini 응답 시간 초과')));
    req.on('error', (e) => reject(netError(e)));
    req.end(text);
  });
  if (answer.status !== 200) {
    let why = ''; try { why = JSON.parse(answer.text).error.status || ''; } catch {}
    throw new CliError('token_failed', `Gemini 임시 토큰 발급 실패: HTTP ${answer.status} ${why}`.trim());
  }
  return { token: parseLiveToken(answer.text).token, expiresAt };
}

async function readStdin() {
  if (process.stdin.isTTY) return '';
  const chunks = [];
  for await (const c of process.stdin) chunks.push(c);
  return Buffer.concat(chunks).toString('utf8');
}

const HELP = `phone — 뮤즈 폰 조종 CLI (좌표는 0–1000 정규화)
  phone setup [--host IP --port 8790]   (stdin: 페어링 문자열 musephone://IP:PORT/TOKEN 또는 토큰)
  phone status | screenshot | ui [--text] [--all]
  phone tap <x> <y> [--confirmed]   | phone tap-text "<문구>" [--confirmed]
  phone swipe <x1> <y1> <x2> <y2> [ms] | phone scroll up|down|left|right
  phone long-press <x> <y> [ms]
  phone type "<텍스트>" [--submit] [--replace] [--confirmed]
  phone key back|home|recents|notifications|quick-settings|enter|delete
  phone launch <패키지|앱 이름|URI>   | phone wait <ms>
  phone check "<화면에서 확인할 내용>"        (Jev 예/아니오 판정)
  phone wait-voice [--timeout 초]
  phone fastlane-token [--minutes 30] [--briefing-file <path>]  (GEMINI_API_KEY로 발급, 또는 --stdin 으로 받은 토큰)
  phone fastlane-log | fastlane-stop
  phone batch [--continue-on-error]   (stdin: JSON 배열)
tap/tap-text/type/key: --for "<사용자가 한 말>" 을 붙이면 Jev가 지시한 일인지도 봅니다. tap: --what "<그 자리에 보이는 것>"
공통: --direct(프록시 미사용) --config <path> --host --port --shots-dir <dir>`;

export async function main(argv) {
  const { flags, pos } = parseArgs(argv);
  const name = pos.shift();
  if (!name || flags.help || name === 'help') return emit({ ok: true, help: HELP }, 0);

  if (name === 'setup') {
    const p = configPath(flags);
    const input = (await readStdin()).trim();
    const pair = parsePairString(input) || parsePairString(pos[0] || '');
    let cfg = {};
    if (fs.existsSync(p)) { try { cfg = JSON.parse(fs.readFileSync(p, 'utf8')); } catch {} }
    if (pair) Object.assign(cfg, pair);
    else if (input) cfg.token = input;
    if (flags.host) cfg.host = flags.host;
    if (flags.port) cfg.port = Number(flags.port);
    cfg.port = cfg.port || 8790;
    if (!cfg.host || !cfg.token) throw new CliError('invalid_args', '호스트와 토큰이 모두 필요합니다(페어링 문자열을 stdin으로 주세요)');
    if (!/^[A-Za-z0-9_\-]{16,}$/.test(cfg.token)) throw new CliError('invalid_args', '토큰 형식이 올바르지 않습니다');
    writeConfig(p, cfg);
    return emit({ ok: true, config: p, host: cfg.host, port: cfg.port, token: 'saved (hidden)' }, 0);
  }

  const cfg = loadConfig(flags);

  let commands;
  if (name === 'fastlane-token') {
    const minutes = num(flags.minutes ?? 30, 'minutes');
    let t;
    if (flags.stdin) t = parseLiveToken(await readStdin());
    else {
      if (!process.env.GEMINI_API_KEY) throw new CliError('config_missing', 'GEMINI_API_KEY가 없습니다. 볼트를 통해 발급한 토큰이면 --stdin 으로 넘기세요');
      t = await mintLiveToken(process.env.GEMINI_API_KEY, minutes);
    }
    const args = { token: t.token, expires_at: t.expiresAt ?? tokenRequest(minutes).expiresAt };
    if (flags['briefing-file']) args.briefing = fs.readFileSync(flags['briefing-file'], 'utf8').slice(0, 4000);
    commands = [{ cmd: 'fastlane_start', args }];
  } else if (name === 'batch') {
    let list;
    try { list = JSON.parse(await readStdin()); } catch { throw new CliError('invalid_args', 'batch는 stdin에 JSON 배열이 필요합니다'); }
    if (!Array.isArray(list) || !list.length) throw new CliError('invalid_args', 'batch는 비어 있지 않은 JSON 배열이 필요합니다');
    commands = list.map(normalizeBatchItem);
  } else commands = [buildCommand(name, pos, flags)];

  const ws = await connect(cfg, flags);
  try {
    if (name !== 'batch') {
      const c = commands[0];
      const res = shapeResult(c, await call(ws, c.cmd, c.args, timeoutFor(c)), flags);
      if (c.cmd === 'status') res.data = { ...ws.welcome.device && { device: ws.welcome.device }, ...res.data, via: ws.via };
      const events = ws.drainEvents();
      if (events.length) res.events = events;
      return emit(res, res.ok ? 0 : 1);
    }
    const results = [];
    let ok = true;
    for (const c of commands) {
      let r;
      try { r = shapeResult(c, await call(ws, c.cmd, c.args, timeoutFor(c)), flags); }
      catch (e) { r = { ok: false, cmd: c.cmd, error: e.code || 'failed', message: e.message }; if (e.code === 'connection_closed' || e.code === 'timeout') { results.push(r); ok = false; break; } }
      results.push(r);
      if (!r.ok) { ok = false; if (!flags['continue-on-error']) break; }
    }
    const out = { ok, count: results.length, total: commands.length, results };
    const events = ws.drainEvents();
    if (events.length) out.events = events;
    return emit(out, ok ? 0 : 1);
  } finally { ws.close(); }
}

const isMain = (() => {
  try { return fs.realpathSync(path.resolve(process.argv[1] || '')) === fs.realpathSync(fileURLToPath(import.meta.url)); }
  catch { return false; }
})();

if (isMain) {
  main(process.argv.slice(2)).catch((e) => {
    const err = e instanceof CliError ? e : new CliError('internal', String(e && e.stack || e));
    emit({ ok: false, error: err.code, message: err.message, ...(err.extra || {}) }, 1);
  });
}
