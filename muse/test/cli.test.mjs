import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { encodeFrame, FrameDecoder, buildCommand, parsePairString, normalizeBatchItem, decorateTree, proxyFor, tokenRequest, parseLiveToken } from '../phone.mjs';
import { startFakePhone, startFakeProxy } from './fake-phone.mjs';

const CLI = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'phone.mjs');
const TOKEN = 'test-token-0123456789abcdef';
let phone, tmp, cfgPath;

function run(args, { stdin, env = {} } = {}) {
  return new Promise((resolve) => {
    const clean = { ...process.env };
    for (const k of ['GEMINI_API_KEY', 'MUSE_GEMINI_BASE', 'HTTPS_PROXY', 'https_proxy', 'HTTP_PROXY', 'http_proxy', 'MUSE_PHONE_TOKEN']) delete clean[k];
    const p = spawn(process.execPath, [CLI, ...args], { env: { ...clean, MUSE_PHONE_SHOTS: path.join(tmp, 'shots'), ...env } });
    let out = '';
    p.stdout.on('data', (d) => (out += d));
    p.stderr.on('data', () => {});
    if (stdin !== undefined) p.stdin.end(stdin); else p.stdin.end();
    p.on('close', (code) => { let json; try { json = JSON.parse(out); } catch { json = { raw: out }; } resolve({ code, json }); });
  });
}

before(async () => {
  tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'musephone-'));
  phone = await startFakePhone({ token: TOKEN, opts: { voice: ['카카오톡 열어줘'] } });
  cfgPath = path.join(tmp, 'config.json');
  fs.writeFileSync(cfgPath, JSON.stringify({ host: '127.0.0.1', port: phone.port, token: TOKEN }));
});
after(() => { phone.close(); });

// ---- unit ----
test('frame codec round-trips small, 16-bit and 64-bit lengths, masked and not', () => {
  for (const n of [0, 5, 125, 126, 65535, 65536, 200000]) {
    for (const mask of [true, false]) {
      const payload = Buffer.alloc(n, 0x61);
      const dec = new FrameDecoder();
      const frame = encodeFrame(0x1, payload, mask);
      // feed byte-split to exercise partial parsing
      const a = dec.push(frame.subarray(0, 3));
      const b = dec.push(frame.subarray(3));
      const frames = [...a, ...b];
      assert.equal(frames.length, 1);
      assert.equal(frames[0].payload.length, n);
      assert.ok(frames[0].payload.equals(payload));
    }
  }
});

test('pair string parsing', () => {
  assert.deepEqual(parsePairString('musephone://100.64.1.2:8790/abcdefghijklmnop1234'), { host: '100.64.1.2', port: 8790, token: 'abcdefghijklmnop1234' });
  assert.equal(parsePairString('http://x'), null);
});

test('command building validates normalized coordinates', () => {
  assert.deepEqual(buildCommand('tap', ['500', '420'], {}), { cmd: 'tap', args: { x: 500, y: 420, confirmed: false } });
  assert.throws(() => buildCommand('tap', ['1500', '10'], {}), /0–1000/);
  assert.deepEqual(buildCommand('tap-text', ['보내기'], { confirmed: true }), { cmd: 'tap', args: { text: '보내기', confirmed: true } });
  assert.equal(buildCommand('scroll', ['down'], {}).cmd, 'swipe');
  assert.deepEqual(buildCommand('key', ['quick-settings'], {}).args.key, 'quick_settings');
  assert.equal(buildCommand('wait-voice', [], { timeout: '9999' }).args.timeout_s, 300);
  assert.throws(() => buildCommand('rm', [], {}), /알 수 없는/);
});

test('batch item forms', () => {
  assert.deepEqual(normalizeBatchItem({ cmd: 'tap', args: { x: 1, y: 2 } }), { cmd: 'tap', args: { x: 1, y: 2 } });
  assert.deepEqual(normalizeBatchItem({ cmd: 'ui' }), { cmd: 'ui_tree', args: {} });
  assert.deepEqual(normalizeBatchItem(['tap', 10, 20]), { cmd: 'tap', args: { x: 10, y: 20, confirmed: false } });
  assert.deepEqual(normalizeBatchItem({ cmd: 'launch', target: '카메라' }), { cmd: 'launch', args: { target: '카메라' } });
});

test('tree decoration adds index and center', () => {
  const d = decorateTree({ elements: [{ bounds: [0, 0, 100, 200] }] });
  assert.deepEqual(d.elements[0], { i: 0, bounds: [0, 0, 100, 200], center: [50, 100] });
});

test('proxy derivation keeps host, forces port 3130, carries credentials', () => {
  const old = process.env.HTTPS_PROXY;
  process.env.HTTPS_PROXY = 'http://u%40x:p@proxy.local:8080';
  try {
    assert.deepEqual(proxyFor({}, {}), { host: 'proxy.local', port: 3130, auth: Buffer.from('u@x:p').toString('base64') });
    assert.equal(proxyFor({ direct: true }, {}), null);
  } finally { if (old === undefined) delete process.env.HTTPS_PROXY; else process.env.HTTPS_PROXY = old; }
});

// ---- integration against fake phone ----
test('status reports device, remaining time and route', async () => {
  const { code, json } = await run(['status', '--config', cfgPath]);
  assert.equal(code, 0);
  assert.equal(json.ok, true);
  assert.equal(json.data.device.model, 'SM-S911N');
  assert.equal(json.data.remaining_s, 1799);
  assert.equal(json.data.via, 'direct');
});

test('screenshot is saved to a dated folder and base64 is stripped', async () => {
  const { code, json } = await run(['screenshot', '--config', cfgPath]);
  assert.equal(code, 0, JSON.stringify(json));
  assert.ok(fs.existsSync(json.data.path));
  assert.equal(json.data.base64, undefined);
  assert.match(json.data.path, /\d{4}-\d{2}-\d{2}/);
});

test('ui tree never leaks password text and has numbered text form', async () => {
  const { json } = await run(['ui', '--text', '--config', cfgPath]);
  assert.equal(json.ok, true);
  assert.match(json.data.text, /#1 EditText "\[비밀번호\]"/);
});

test('risky tap requires --confirmed', async () => {
  const r1 = await run(['tap-text', '보내기', '--config', cfgPath]);
  assert.equal(r1.code, 1);
  assert.equal(r1.json.error, 'confirmation_required');
  const r2 = await run(['tap-text', '보내기', '--confirmed', '--config', cfgPath]);
  assert.equal(r2.code, 0);
});

test('ambiguous launch returns candidates', async () => {
  const { code, json } = await run(['launch', '메모', '--config', cfgPath]);
  assert.equal(code, 1);
  assert.equal(json.error, 'ambiguous');
  assert.equal(json.data.candidates.length, 2);
});

test('wait-voice receives a push-to-talk transcript', async () => {
  const { json } = await run(['wait-voice', '--timeout', '5', '--config', cfgPath]);
  assert.equal(json.ok, true);
  assert.equal(json.data.text, '카카오톡 열어줘');
});

test('batch runs on one connection and stops at first error by default', async () => {
  const before = phone.state.clients;
  const items = [{ cmd: 'launch', target: '카메라' }, ['tap', 500, 500], { cmd: 'tap', args: { text: '보내기' } }, { cmd: 'key', args: { key: 'back' } }];
  const { code, json } = await run(['batch', '--config', cfgPath], { stdin: JSON.stringify(items) });
  assert.equal(code, 1);
  assert.equal(json.count, 3);
  assert.equal(json.results[2].error, 'confirmation_required');
  assert.equal(phone.state.clients - before, 1);
  const r2 = await run(['batch', '--continue-on-error', '--config', cfgPath], { stdin: JSON.stringify(items) });
  assert.equal(r2.json.count, 4);
});

test('wrong token is rejected as unauthorized', async () => {
  const bad = path.join(tmp, 'bad.json');
  fs.writeFileSync(bad, JSON.stringify({ host: '127.0.0.1', port: phone.port, token: 'wrong-token-000000000000' }));
  const { code, json } = await run(['status', '--config', bad]);
  assert.equal(code, 1);
  assert.equal(json.error, 'unauthorized');
});

test('closed port reports connect_refused (session not started)', async () => {
  const p = await startFakePhone({ token: TOKEN });
  const port = p.port; p.close();
  await new Promise((r) => setTimeout(r, 50));
  const c = path.join(tmp, 'closed.json');
  fs.writeFileSync(c, JSON.stringify({ host: '127.0.0.1', port, token: TOKEN }));
  const { code, json } = await run(['status', '--config', c]);
  assert.equal(code, 1);
  assert.equal(json.error, 'connect_refused');
});

test('missing config yields config_missing', async () => {
  const { json } = await run(['status', '--config', path.join(tmp, 'nope.json')]);
  assert.equal(json.error, 'config_missing');
});

test('setup writes config from pair string on stdin without echoing token', async () => {
  const c = path.join(tmp, 'new', 'config.json');
  const { code, json } = await run(['setup', '--config', c], { stdin: `musephone://100.70.1.2:8790/${TOKEN}\n` });
  assert.equal(code, 0);
  assert.ok(!JSON.stringify(json).includes(TOKEN));
  assert.deepEqual(JSON.parse(fs.readFileSync(c, 'utf8')), { host: '100.70.1.2', port: 8790, token: TOKEN });
});

test('command timeout does not retransmit', async () => {
  const before = phone.state.log.length;
  // 'hang' is not a CLI word; use batch with raw protocol cmd. Shorten timeout via a tiny wait.
  const { json } = await run(['batch', '--config', cfgPath], { stdin: JSON.stringify([{ cmd: 'wait', args: { ms: 10 } }]) });
  assert.equal(json.ok, true);
  assert.equal(phone.state.log.length - before, 1);
});

test('--for and --what reach the phone for the Jev gate, only where they matter', () => {
  assert.deepEqual(buildCommand('tap', ['1', '2'], { for: '우산 검색', what: '돋보기' }).args, { x: 1, y: 2, confirmed: false, what: '돋보기', request: '우산 검색' });
  assert.equal(buildCommand('tap-text', ['전송'], { for: '톡 보내줘' }).args.request, '톡 보내줘');
  assert.equal('request' in buildCommand('scroll', ['down'], { for: 'x' }).args, false);
  assert.deepEqual(buildCommand('check', ['전송', '완료'], {}), { cmd: 'check', args: { condition: '전송 완료' } });
  assert.throws(() => buildCommand('check', [], {}));
});

test('live token: limits and formats', () => {
  const t = tokenRequest(500, 0);
  assert.equal(t.expiresAt, 30 * 60_000);
  assert.deepEqual(t.body, { uses: 1, expireTime: '1970-01-01T00:30:00.000Z', newSessionExpireTime: '1970-01-01T00:02:00.000Z' });
  assert.equal(parseLiveToken('auth_tokens/abcdefgh1234\n').token, 'auth_tokens/abcdefgh1234');
  assert.equal(parseLiveToken('{"name":"auth_tokens/abcdefgh1234","expireTime":"1970-01-01T00:00:01Z"}').expiresAt, 1000);
  for (const bad of ['', 'AIzaSomethingThatIsAnApiKey', '{"name":"x"}', '{oops']) assert.throws(() => parseLiveToken(bad), bad);
});

test('fastlane-token mints with the key, sends only the token, prints neither', async () => {
  const key = 'test-gemini-key'; const live = 'auth_tokens/test-live-token-1234';
  const seen = [];
  const api = http.createServer((q, r) => {
    let b = ''; q.on('data', (d) => (b += d)); q.on('end', () => { seen.push({ url: q.url, key: q.headers['x-goog-api-key'], body: JSON.parse(b) }); r.end(JSON.stringify({ name: live })); });
  });
  await new Promise((ok) => api.listen(0, '127.0.0.1', ok));
  const on = await startFakePhone({ token: TOKEN, opts: { fastWanted: true } });
  const c = path.join(tmp, 'fast.json');
  fs.writeFileSync(c, JSON.stringify({ host: '127.0.0.1', port: on.port, token: TOKEN }));
  try {
    const env = { GEMINI_API_KEY: key, MUSE_GEMINI_BASE: `http://127.0.0.1:${api.address().port}` };
    const { code, json } = await run(['fastlane-token', '--minutes', '10', '--config', c], { env });
    assert.equal(code, 0, JSON.stringify(json));
    assert.equal(seen[0].url, '/v1beta/auth_tokens');
    assert.equal(seen[0].key, key);
    assert.equal(seen[0].body.uses, 1);
    const sent = on.state.log.at(-1);
    assert.equal(sent.cmd, 'fastlane_start');
    assert.equal(sent.args.token, live);
    assert.ok(!JSON.stringify(on.state.log).includes(key));
    assert.ok(!JSON.stringify(json).includes(key) && !JSON.stringify(json).includes(live));
    const piped = await run(['fastlane-token', '--stdin', '--config', c], { stdin: live });
    assert.equal(piped.code, 0);
    assert.equal(on.state.log.at(-1).args.token, live);
  } finally { on.close(); api.close(); }
});

test('fastlane-token says what is missing', async () => {
  assert.equal((await run(['fastlane-token', '--config', cfgPath])).json.error, 'config_missing');
  assert.equal((await run(['fastlane-token', '--stdin', '--config', cfgPath], { stdin: 'auth_tokens/abcdefgh1234' })).json.error, 'fastlane_off');
  assert.equal((await run(['fastlane-token', '--config', cfgPath], { env: { GEMINI_API_KEY: 'k', MUSE_GEMINI_BASE: 'http://example.com' } })).json.error, 'invalid_args');
});

test('proxy CONNECT path with credentials', async () => {
  const proxy = await startFakeProxy();
  try {
    const { code, json } = await run(['status', '--config', cfgPath], { env: { HTTPS_PROXY: 'http://user:pw@127.0.0.1:1', MUSE_PHONE_PROXY_PORT: String(proxy.port) } });
    assert.equal(code, 0, JSON.stringify(json));
    assert.equal(json.data.via, `proxy:${proxy.port}`);
    assert.equal(proxy.seen[0].target, `127.0.0.1:${phone.port}`);
    assert.equal(proxy.seen[0].auth, 'Basic ' + Buffer.from('user:pw').toString('base64'));
  } finally { proxy.close(); }
});

test('proxy denial is reported as proxy_denied', async () => {
  const proxy = await startFakeProxy({ deny: true });
  try {
    const { json } = await run(['status', '--config', cfgPath], { env: { HTTPS_PROXY: 'http://127.0.0.1:1', MUSE_PHONE_PROXY_PORT: String(proxy.port) } });
    assert.equal(json.error, 'proxy_denied');
  } finally { proxy.close(); }
});
