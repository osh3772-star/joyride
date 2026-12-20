// Fake phone app server + fake CONNECT proxy for testing phone.mjs without a device.
// Speaks the same protocol v1 as the Android app (raw WebSocket server, zero deps).
import net from 'node:net';
import crypto from 'node:crypto';
import { encodeFrame, FrameDecoder } from '../phone.mjs';

// 1x1 white JPEG
const JPEG = '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAAA//EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AN//Z';

export function startFakePhone({ token = 'test-token-0123456789abcdef', host = '127.0.0.1', port = 0, opts = {} } = {}) {
  const state = { log: [], voice: [...(opts.voice || [])], password: !!opts.password, clients: 0 };
  const server = net.createServer((sock) => {
    state.clients++;
    let buf = Buffer.alloc(0);
    let upgraded = false;
    let authed = false;
    const dec = new FrameDecoder();
    const send = (o) => sock.write(encodeFrame(0x1, JSON.stringify(o), false));
    sock.on('error', () => {});
    sock.on('data', (d) => {
      if (!upgraded) {
        buf = Buffer.concat([buf, d]);
        const i = buf.indexOf('\r\n\r\n');
        if (i < 0) return;
        const head = buf.subarray(0, i).toString('latin1');
        const key = (/sec-websocket-key:\s*(\S+)/i.exec(head) || [])[1];
        const acc = crypto.createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
        sock.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acc}\r\n\r\n`);
        upgraded = true;
        // Send a ping to exercise the client's pong path.
        sock.write(encodeFrame(0x9, 'hi', false));
        d = buf.subarray(i + 4);
        if (!d.length) return;
      }
      for (const f of dec.push(d)) {
        if (f.opcode === 0x8) { sock.end(); return; }
        if (f.opcode !== 0x1) continue;
        const m = JSON.parse(f.payload.toString('utf8'));
        if (!authed) {
          if (m.type === 'hello' && m.token === token) {
            authed = true;
            send({ type: 'welcome', version: 1, device: { model: 'SM-S911N', android: '16', screen: { w: 1080, h: 2340 } }, session_ends_at: new Date(Date.now() + 1800e3).toISOString() });
          } else {
            send({ type: 'error', error: 'unauthorized' });
            sock.end(encodeFrame(0x8, Buffer.concat([Buffer.from([0x0f, 0xa1]), Buffer.from('unauthorized')]), false));
          }
          continue;
        }
        if (m.type !== 'cmd') continue;
        state.log.push({ cmd: m.cmd, args: m.args });
        handle(m).then((r) => send({ type: 'result', id: m.id, ...r }));
      }
    });
  });

  async function handle(m) {
    const a = m.args || {};
    switch (m.cmd) {
      case 'status': return { ok: true, data: { online: true, remaining_s: 1799, foreground: 'com.sec.android.app.launcher', accessibility: true } };
      case 'screenshot':
        if (state.password) return { ok: false, error: 'password_field_focused' };
        // Big payload to exercise 64-bit length frames.
        return { ok: true, data: { mime: 'image/jpeg', base64: JPEG, width: 720, height: 1560, pad: 'x'.repeat(opts.bigPad || 70000) } };
      case 'ui_tree':
        if (state.password) return { ok: false, error: 'password_field_focused' };
        return { ok: true, data: { package: 'com.android.settings', elements: [
          { text: '설정', desc: '', class: 'TextView', bounds: [40, 60, 300, 100], clickable: false, editable: false },
          { text: '', desc: '', class: 'EditText', bounds: [92, 769, 907, 833], clickable: true, editable: true, password: true },
        ] } };
      case 'tap':
        if (a.text === '보내기' && !a.confirmed) return { ok: false, error: 'confirmation_required', data: { label: '보내기' } };
        return { ok: true, data: { x: a.x, y: a.y, method: a.text ? 'node' : 'gesture' } };
      case 'swipe': case 'long_press': case 'key': case 'type': return { ok: true, data: { done: true, args: a } };
      case 'launch':
        if (a.target === '메모') return { ok: false, error: 'ambiguous', data: { candidates: [{ label: 'Samsung Notes', package: 'com.samsung.android.app.notes' }, { label: '메모', package: 'x.memo' }] } };
        return { ok: true, data: { package: 'com.sec.android.app.camera' } };
      case 'wait': await new Promise((r) => setTimeout(r, Math.min(a.ms, 2000))); return { ok: true, data: {} };
      case 'wait_voice': {
        const v = state.voice.shift();
        if (!v) { await new Promise((r) => setTimeout(r, Math.min(a.timeout_s * 1000, 1500))); return { ok: false, error: 'timeout' }; }
        return { ok: true, data: { type: 'voice', text: v, ts: new Date().toISOString() } };
      }
      case 'check': return { ok: true, data: { answer: 'yes', probability: 0.97 } };
      case 'fastlane_start': return opts.fastWanted ? { ok: true, data: { state: 'connecting' } } : { ok: false, error: 'fastlane_off' };
      case 'fastlane_log': return { ok: true, data: { state: 'off', lines: [{ who: 'user', text: '카메라 열어줘' }] } };
      case 'hang': return new Promise(() => {});
      default: return { ok: false, error: 'invalid_args', message: `unknown ${m.cmd}` };
    }
  }

  return new Promise((resolve) => server.listen(port, host, () => resolve({ server, port: server.address().port, state, close: () => server.close() })));
}

// Minimal HTTP CONNECT proxy. Records requested targets and auth.
export function startFakeProxy({ deny = false } = {}) {
  const seen = [];
  const server = net.createServer((client) => {
    let buf = Buffer.alloc(0);
    client.on('error', () => {});
    const onData = (d) => {
      buf = Buffer.concat([buf, d]);
      const i = buf.indexOf('\r\n\r\n');
      if (i < 0) return;
      client.off('data', onData);
      const head = buf.subarray(0, i).toString('latin1');
      const [, target] = /^CONNECT (\S+) HTTP/.exec(head) || [];
      seen.push({ target, auth: (/proxy-authorization:\s*(.+)/i.exec(head) || [])[1] || null });
      if (deny) { client.end('HTTP/1.1 403 Forbidden\r\n\r\n'); return; }
      const [h, p] = target.split(':');
      const up = net.connect(Number(p), h, () => {
        client.write('HTTP/1.1 200 Connection Established\r\n\r\n');
        const rest = buf.subarray(i + 4);
        if (rest.length) up.write(rest);
        client.pipe(up); up.pipe(client);
      });
      up.on('error', () => client.end('HTTP/1.1 502 Bad Gateway\r\n\r\n'));
    };
    client.on('data', onData);
  });
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port, seen, close: () => server.close() })));
}

if (process.argv[1] && process.argv[1].endsWith('fake-phone.mjs')) {
  const port = Number(process.argv[2] || 8790);
  startFakePhone({ port, host: process.argv[3] || '127.0.0.1' }).then((p) => console.error(`fake phone on ${p.port}, token test-token-0123456789abcdef`));
}
