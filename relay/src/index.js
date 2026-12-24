// Perch relay: lets a browser anywhere reach the camera phone at home.
//
// The phone opens one connection out to this relay and keeps it. Each browser request is passed down that
// connection and the phone's answer is passed back. Nothing is stored here except a fingerprint of the phone's
// key, so that no other phone can take this address over. Sign-in is checked by the phone itself.
import { DurableObject } from 'cloudflare:workers';

const REQUEST = 1, CANCEL = 2, CREDIT = 3;         // relay to phone
const DATA = 1, END = 2;                           // phone to relay
const HEAD_LIMIT = 16384, BODY_LIMIT = 16384, WAIT_MS = 20000;

export default {
  async fetch(request, env) {
    const camera = env.CAMERA.get(env.CAMERA.idFromName('home'), { locationHint: env.REGION || 'apac' });
    return camera.fetch(request);
  },
};

const hex = async text => [...new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text)))]
  .map(b => b.toString(16).padStart(2, '0')).join('');

function frame(type, id, payload = new Uint8Array(0)) {
  const out = new Uint8Array(5 + payload.length);
  out[0] = type;
  new DataView(out.buffer).setUint32(1, id);
  out.set(payload, 5);
  return out;
}

export class Camera extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.calls = new Map();
    this.next = (Math.random() * 0x7fffffff) | 0;
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === '/camera') return this.connect(request);
    const phone = this.phone();
    if (!phone) return offline(request, url);
    return this.pass(phone, request, url);
  }

  phone() {
    const all = this.ctx.getWebSockets().filter(s => s.readyState === WebSocket.OPEN);
    return all.sort((a, b) => b.deserializeAttachment().at - a.deserializeAttachment().at)[0];
  }

  /** The first phone to connect owns this relay. Change PAIRING in wrangler.jsonc to let a new phone take over. */
  async connect(request) {
    const key = (request.headers.get('Authorization') || '').replace('Bearer ', '');
    if (request.headers.get('Upgrade') !== 'websocket' || !/^[0-9a-f]{64}$/.test(key)) return new Response('Not found', { status: 404 });
    const mark = this.env.PAIRING + ':' + await hex(key), owner = await this.ctx.storage.get('owner');
    if (owner && owner !== mark && owner.split(':')[0] === String(this.env.PAIRING)) return new Response('Another phone uses this relay', { status: 403 });
    if (owner !== mark) await this.ctx.storage.put('owner', mark);
    for (const old of this.ctx.getWebSockets()) try { old.close(4000, 'replaced'); } catch { }
    const pair = new WebSocketPair();
    pair[1].serializeAttachment({ at: Date.now() });
    this.ctx.acceptWebSocket(pair[1]);
    return new Response(null, { status: 101, webSocket: pair[0] });
  }

  async pass(phone, request, url) {
    if (request.method !== 'GET' && request.method !== 'POST') return new Response('Not allowed', { status: 405 });
    const body = request.method === 'POST' ? new Uint8Array(await request.arrayBuffer()) : new Uint8Array(0);
    if (body.length > BODY_LIMIT) return new Response('Too large', { status: 413 });
    let head = `${request.method} ${url.pathname}${url.search} HTTP/1.1\r\n`;
    for (const h of ['Cookie', 'X-Perch', 'Content-Type']) {
      const v = request.headers.get(h);
      if (v && !/[\r\n]/.test(v)) head += `${h}: ${v}\r\n`;
    }
    head += `X-Relay-Ip: ${request.headers.get('CF-Connecting-IP') || 'unknown'}\r\nContent-Length: ${body.length}\r\n\r\n`;
    const text = new TextEncoder().encode(head), all = new Uint8Array(text.length + body.length);
    all.set(text);
    all.set(body, text.length);

    const id = this.next = (this.next + 1) >>> 0;
    const call = { phone, queue: [], head: new Uint8Array(0), started: false, ended: false, wake: null };
    const answer = new Promise((ok, fail) => { call.ok = ok; call.fail = fail; });
    this.calls.set(id, call);
    const timer = setTimeout(() => call.fail(new Error('timeout')), WAIT_MS);
    try {
      phone.send(frame(REQUEST, id, all));
      const { status, headers } = await answer;
      const stop = () => { if (this.calls.delete(id)) try { phone.send(frame(CANCEL, id)); } catch { } };
      const stream = new ReadableStream({
        // Asked for only when the browser has room, so a slow connection slows the phone down instead of piling up here.
        pull: async c => {
          while (!call.queue.length && !call.ended && !call.error) await new Promise(f => { call.wake = f; });
          const part = call.queue.shift();
          if (part) {
            c.enqueue(part);
            const n = new Uint8Array(4);
            new DataView(n.buffer).setUint32(0, part.length);
            if (this.calls.has(id)) try { phone.send(frame(CREDIT, id, n)); } catch { }
          } else if (call.error) {
            c.error(call.error);
          } else {
            c.close();
          }
        },
        cancel: stop,
      }, { highWaterMark: 0 });
      request.signal?.addEventListener('abort', stop);
      return new Response(stream, { status, headers });
    } catch (e) {
      this.calls.delete(id);
      return offline(request, url);
    } finally {
      clearTimeout(timer);
    }
  }

  webSocketMessage(ws, message) {
    if (typeof message === 'string') return;
    const all = new Uint8Array(message), type = all[0], id = new DataView(message).getUint32(1), call = this.calls.get(id);
    if (!call || call.phone !== ws) return;
    if (type === DATA) {
      let part = all.subarray(5);
      if (!call.started) {
        const joined = new Uint8Array(call.head.length + part.length);
        joined.set(call.head);
        joined.set(part, call.head.length);
        const end = headEnd(joined);
        if (end < 0) {
          call.head = joined;
          if (joined.length > HEAD_LIMIT) call.fail(new Error('bad answer'));
          return;
        }
        call.started = true;
        call.ok(parse(joined.subarray(0, end)));
        part = joined.subarray(end);
      }
      if (part.length) call.queue.push(part);
    } else if (type === END) {
      call.ended = true;
      this.calls.delete(id);
      if (!call.started) call.fail(new Error('no answer'));
    }
    call.wake?.();
  }

  webSocketClose(ws) {
    for (const [id, call] of this.calls) {
      if (call.phone !== ws) continue;
      this.calls.delete(id);
      call.error = new Error('The camera disconnected');
      call.fail(call.error);
      call.wake?.();
    }
  }

  webSocketError(ws) { this.webSocketClose(ws); }
}

function headEnd(b) {
  for (let i = 3; i < b.length; i++) if (b[i] === 10 && b[i - 1] === 13 && b[i - 2] === 10 && b[i - 3] === 13) return i + 1;
  return -1;
}

function parse(bytes) {
  const lines = new TextDecoder().decode(bytes).split('\r\n'), headers = new Headers({ 'X-Robots-Tag': 'noindex' });
  for (const l of lines.slice(1)) {
    const k = l.indexOf(':');
    if (k > 0 && !/^(connection|content-length)$/i.test(l.slice(0, k))) headers.append(l.slice(0, k), l.slice(k + 1).trim());
  }
  return { status: +lines[0].split(' ')[1] || 502, headers };
}

function offline(request, url) {
  if (url.pathname !== '/') return new Response('The camera is not connected', { status: 503, headers: { 'Cache-Control': 'no-store' } });
  return new Response(`<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="refresh" content="10"><title>Perch</title>
<style>body{margin:0;min-height:100vh;display:grid;place-content:center;padding:24px;text-align:center;background:#12332e;color:#e8f1ed;font:18px/1.45 system-ui,sans-serif}h1{font-size:26px;margin:0 0 8px}p{margin:0;color:#9dbbb3;max-width:36ch}</style>
<h1>The camera is not connected</h1><p>Check that its phone is on, has internet and has Perch running. This page tries again every 10 seconds.</p></html>`,
    { status: 503, headers: { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'X-Robots-Tag': 'noindex' } });
}
